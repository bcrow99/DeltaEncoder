# DeltaEncoder
Compressing images by quantizing data, extracting delta values, and then doing compression on the delta values.  Originally the focus was on the deltas, but now concerned more with the entropy encoding. 

## Build and run

Compile the `.java` files with any JDK 8 or later, then run the programs
directly:

```
javac *.java
java DeltaWriter image.png         # compress an image (Save writes foo)
java DeltaWriter image.png out.dw  # ... Save writes out.dw
java DeltaReader foo               # view a compressed file
```

The writers take an image file (PNG, JPEG, GIF or BMP), or open a file chooser if
you don't give one, and optionally after it the file to save to. **File > Save**
writes the compressed image to that file, or if none was given to a file called
`foo` in the current folder; the matching reader opens it. In SimpleWriter,
SimpleWriter2, HuffmanWriter, HuffmanWriter2, GenericWriter and PixelWriter,
**File > Decode Check** (off unless switched on) makes Save also decode what it coded and say
whether it comes back the same: Save is faster without it, and if a file doesn't
decode right in its reader, switching it on tells whether the writer or the
reader is at fault.

| Writer | Reader |
|---|---|
| SimpleWriter | SimpleReader |
| SimpleWriter2 | SimpleReader2 |
| HuffmanWriter | HuffmanReader |
| HuffmanWriter2 | HuffmanReader2 |
| GenericWriter | GenericReader |
| PacketWriter | PacketReader |
| DeltaWriter, DeltaWriter2 | DeltaReader |
| BlockWriter | BlockReader |

GenericWriter and GenericReader are NativeEncoder's NativeWriter and
NativeReader in Java alone (no C library to build). GenericWriter's
**Quantization > Smoothing** smooths the image before it's quantized
(SmoothMapper, the same file as NativeEncoder's: G, G-R and G-B, each with
its own Bilateral and Anisotropic levels, 0 to 10), the
same image to the bit as NativeWriter's and generic_writer.py's; the file
format doesn't change. SimpleWriter2's and
HuffmanWriter's codings in one program (the **Entropy** menu), each with the
least-squares deltas or the average filter (the **Delta** menu), in up to 64
bands. They write and read the same files as NativeWriter and NativeReader, byte
for byte; with the least-squares deltas those are SimpleWriter2's and
HuffmanWriter's files, so GenericReader opens those too. The Entropy menu also
has Huffman tables (neighbour Huffman), HuffmanWriter2's coding (and files),
and Context tables (ContextTables): fixed tables chosen by each delta's
context in place of the context aware coding's adaptive models. A delta's
context is the channel's own: its neighbours' activity (the context aware
coding's buckets) and its second opinion (the median edge detector's distance
from the prediction). Each channel's deltas are counted once by context, the
counts written as tables (how finely chosen by the coded size), and the
deltas rANS coded with them (a table lookup and a multiply a symbol, no
division). No other channel is used, so all the channels and bands decode at
the same time. The files are about 1-8% bigger than context aware's (more
when quantized; smaller than both Huffman codings'), and decode about three
times as fast (Context tables format 'T' 2; GenericReader still reads
version 1, which used the context aware coding's contexts).

GenericWriter and GenericReader also code **deep images**: 16-bit PNGs whose
values have more than 8 bits, such as ArwDemosaic's camera colours (14 bits).
The precision is found from the values (DeepImage), and everything is coded
at it: Color Resolution then drops up to depth - 1 bits, and every coding,
delta type and band count works as for 8 bits. Smoothing works on them in a
square-root domain, where the sensor's noise is about the same at every
brightness (SmoothMapper), so a level does about what it does to an 8-bit
image: on an A7 IV crop at ISO 100, the ISO 100 levels with 3 bits dropped
make the file 38% the size of the lossless one. Smoothing > Levels for the
Camera and ISO sets the levels measured for the camera at the shot's ISO
(SmoothMapper.levelsFor), from the PNG's text entries; so far the A7 IV's,
from its IsoLadder and IsoLadder3 ladders, and the Galaxy S24 Ultra's main
camera (f/1.7) and 5x telephoto (f/3.4) in MotionCam's DNGs, from its
IsoLadder4 and IsoLadder5 ladders. The preview shows camera colours with their white
balance, colour matrix and sRGB curve, from the PNG's text entries. The file
starts with a prefix (DeepImage: 'D', the depth and the PNG's profile, gamma
and text entries), then is the usual format; 8-bit images' files are
unchanged. `java GenericReader file [out.png]` writes the decoded image: a
deep one as a 16-bit PNG with its profile and text entries (byte-identical to
the original when coded losslessly), an 8-bit one as an ordinary PNG.
DeltaEncoder3's generic_writer.py and generic_reader.py and NativeEncoder's
NativeWriter and NativeReader write and read the same deep files, smoothing
included, byte for byte.

HuffmanWriter2 and HuffmanReader2 have a Huffman coding of their own: the
deltas (least-squares or average, the **Delta** menu) are coded directly, with
no unary strings, by Huffman tables chosen from each delta's neighbours (how big
the deltas already coded to its left and above are), so the file needn't say
which table is used where. In the quietest parts runs of zeros are coded as one
symbol (as in lossless JPEG-LS) and other deltas two at a time. A delta coded
on its own has its sign flipped where its neighbours' (left + above) is
negative, so the tables can give their short codes to the way the
neighbours go (format version 2: about 1-3% smaller with the average deltas,
a few tenths of a percent with least squares). Version 3 adds the context
aware coding's second opinion: how far the median edge detector is from the
prediction (its JPEG-LS gradient level, 0 to 4 either way) picks the tables
too, flips a delta's sign where it's negative and breaks the run mode where
it isn't 0 (about 2% smaller, up to 5% on the finch; the decoder needs the
values for it, so it decodes a pixel at a time as the channel is rebuilt).
Versions 1 and 2 files are still read. Its files are
smaller than HuffmanWriter's on the test photos (7-12% lossless, 1-5% at the
default quantization), and with the average deltas it codes and decodes about
twice as fast. It doesn't use Deflate, so the files don't depend on a zlib.

HuffmanWriter's and GenericWriter's Huffman files (Huffman formats 3 and 4)
don't use Deflate either: their code lengths are coded the same compact way.
HuffmanReader, GenericReader and NativeReader still read the earlier versions
(1 and 2), whose code lengths were Deflated.

## Reading raw camera files

ArwReader reads the raw sensor values from a Sony ARW file in Java alone (no
LibRaw): one array of shorts with a value for every pixel well, row by row,
as the camera recorded them (14-bit, black level included), and `colorAt(x, y)`
gives the colour of the filter over each well (RED, GREEN or BLUE). It also
gives the black and white levels and the camera's crop. It reads the A7 IV's
three full-size RAW File Types: Lossless Comp (L) (tiled lossless JPEG),
Uncompressed, and Compressed (Sony's lossy format, also on older cameras,
whose 11-bit values go through the file's tone curve to 14 bits). Its values
match LibRaw's exactly. It also decrypts Sony's private block for the camera's white
balance. `java ArwReader file.ARW [out.raw]` prints what it read, and with
out.raw writes the values as little-endian 16-bit words.

ArwDemosaic turns those values into red, green and blue images of shorts at
the sensor's precision: the black level off, then Malvar, He and Cutler's
gradient-corrected interpolation for each well's two missing colours, over
the camera's crop. By default nothing else is applied: the values are the
camera's own linear colours (0 to 15871 on the A7 IV), which compress best
(white balance alone stretches red and blue by about 2). What's needed to
show them goes into the PNG instead: an ICC profile (the camera's colour
matrix with the white balance folded in, and a linear curve), which
colour-managed programs such as Photoshop use, and text entries with the
camera model, levels, white balance and matrices. --white-balance applies
the white balance to the values; --srgb gives standard sRGB in 16 bits (white
balance, colour matrix and sRGB curve; within 0.01% of LibRaw's levels). The
colour matrix is in a table by camera model (the A7 IV's for now).
`java ArwDemosaic file.ARW out.png [--white-balance | --srgb]` writes a
16-bit-per-channel PNG (linear values times 4).

Both readers also give how the shot was taken (Exif: the ISO, exposure
time, f-number and focal lengths), and the PNGs carry it as text entries
("ISO", "Exposure time", "F-number", "Focal length", "Focal length (35 mm
film)"): GenericWriter sets its smoothing from the camera and ISO, and the
f-number and focal length tell a phone's cameras apart. MotionCam writes a
phone camera's focal length in 35 mm film terms as its focal length, and no
35 mm figure; for the phones DngReader knows (so far the Galaxy S24 Ultra's
four cameras, told apart by their f-numbers), both are put right, as the
phone's own camera app writes them, and the PNG's "DNG focal length" entry
keeps the figure as written.

DngReader and DngDemosaic do the same for DNG files (phones, many cameras,
Adobe's DNG Converter), again in Java alone. DngReader reads a colour mosaic
(such as MotionCam's) or linear raw, already demosaiced by the camera (such
as a Samsung phone's Pro mode), stored uncompressed (8, 16 or packed bits)
or as lossless JPEG in strips or tiles; lossy JPEG and JPEG XL DNGs are
refused. It puts the values in standard form, as the DNG specification
says: the linearization table, the black levels (with their repeat pattern
and row and column deltas) taken off, and the lens shading maps of
OpcodeList2 (GainMap) applied, which phones use for their dark corners;
then scaled by a power of 2 to a full scale of up to 14 bits, so the gains
add no rounding. Without gain maps they're the file's values exactly. The
white balance (AsShotNeutral) and the colour matrix (ColorMatrix, for D65
if there's one, with CameraCalibration and AnalogBalance) come from the file
itself, so no table of cameras is needed. DngDemosaic demosaics a mosaic
with ArwDemosaic's own code (both readers are MosaicMappers), takes linear raw
as it is, and writes the same three PNGs with a profile and text entries,
for GenericWriter's deep images: `java DngDemosaic file.dng out.png
[--white-balance | --srgb]`; `java DngReader file.dng` prints what it read.
On a MotionCam and a Samsung DNG, the values read match LibRaw's exactly
(the MotionCam's with the same gain maps applied), and the sRGB images are
within 0.2% of LibRaw's levels (the Samsung's, with no demosaicing, 82 dB
from it). Both readers give the file's Orientation tag; ArwDemosaic and
DngDemosaic write the image as stored, Demosaicer turns it upright.

Demosaicer does both, ARW and DNG, in windows or from the command line, a
file or a folder at a time. `java Demosaicer [file]` opens a raw file (or
asks what to do) and shows it upright in sRGB; File > Save... asks which of
the three outputs to write, whether to turn it upright, and where; File >
Convert Folder... converts every ARW and DNG in a folder the same way, in a
window that shows how far it has got. `java Demosaicer in out
[--white-balance | --srgb] [--as-stored]` does it without windows: in a raw
file or a folder, out a PNG or a folder (name.png, name_wb.png or
name_srgb.png for each raw file); upright unless --as-stored.
